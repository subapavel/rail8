package dev.rail8.runtime.access;

import io.vertx.core.json.JsonObject;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.random.RandomGenerator;

/**
 * {@link Access} in memory, for tests: the same rules as {@link PgAccess} over a {@link Store} that several of them may share,
 * as the nodes of a pool share Postgres. A transaction runs on a copy of the store under its lock and replaces it only when it
 * returns.
 */
public final class MemoryAccess extends Accounts {

    private final Store store;
    private final Optional<Caller> fixed;

    /**
     * An access over {@code store}.
     *
     * @param adminToken the node's {@code RAIL8_ADMIN_TOKEN}: the emergency key in its form, the shared token otherwise
     */
    public MemoryAccess(Store store, Clock clock, PasswordHash hash, HashPlaces places, RandomGenerator random, Optional<String> adminToken) {
        this(store, clock, hash, places, random, adminToken, Optional.empty());
    }

    private MemoryAccess(Store store, Clock clock, PasswordHash hash, HashPlaces places, RandomGenerator random, Optional<String> adminToken,
                         Optional<Caller> fixed) {
        super(clock, hash, places, random, adminToken);
        this.store = Objects.requireNonNull(store, "store");
        this.fixed = fixed;
    }

    /** An access over a new store with the bridge open and no user: a node of today's admin API with {@code adminToken}. */
    public static MemoryAccess bridge(Optional<String> adminToken) {
        return new MemoryAccess(new Store(), Clock.systemUTC(), new Argon2id(new SecureRandom()), new HashPlaces(), new SecureRandom(),
                adminToken);
    }

    static MemoryAccess fixed(Caller caller) {
        Objects.requireNonNull(caller, "caller");
        return new MemoryAccess(new Store(), Clock.systemUTC(), new Argon2id(new SecureRandom()), new HashPlaces(), new SecureRandom(),
                Optional.empty(), Optional.of(caller));
    }

    @Override
    public Caller authenticate(Optional<String> authorization, Optional<String> declaredActor, boolean changes) {
        return fixed.isPresent() ? fixed.get() : super.authenticate(authorization, declaredActor, changes);
    }

    /** The store this access keeps its users in. */
    public Store store() {
        return store;
    }

    @Override
    protected <T> T query(Function<Tx, T> work) {
        return transaction(work);
    }

    @Override
    protected <T> T transaction(Function<Tx, T> work) {
        store.lock.lock();
        try {
            State copy = store.state.copy();
            T result = work.apply(copy);
            store.state = copy;
            return result;
        } finally {
            store.lock.unlock();
        }
    }

    /** The users, sessions, tokens, devices, login limits, bridge marker and audit of one installation, in memory. */
    public static final class Store {

        private final ReentrantLock lock = new ReentrantLock();
        private State state = new State();

        /** Closes the bridge's marker, as the cut does. */
        public void closeBridge() {
            lock.lock();
            try {
                state.bridgeOpen = false;
            } finally {
                lock.unlock();
            }
        }

        /** The access model's stored format set to {@code format}. */
        public void format(int format) {
            model(m -> m.format = format);
        }

        /** How long a directory's membership counts after it was last confirmed. */
        public void directoryAge(Duration maxAge) {
            model(m -> m.directoryAge = maxAge);
        }

        /** A role of one's own {@code id} holding the action ids {@code actions}, made or replaced. */
        public void ownRole(String id, List<String> actions) {
            model(m -> m.roles.put(id, List.copyOf(actions)));
        }

        /** A team {@code name}. */
        public void team(String name) {
            model(m -> m.teams.add(name));
        }

        /** The user {@code user} made an administrator of {@code team}. */
        public void administers(String team, String user) {
            model(m -> m.administrators.add(new Administrator(team, userId(user))));
        }

        /** A group {@code name}, of {@code team} or of none. */
        public void group(String name, Optional<String> team) {
            model(m -> m.groups.put(name, team));
        }

        /** The user {@code user} in {@code group} by {@code membership}. */
        public void member(String group, String user, Membership membership) {
            model(m -> m.members.add(new Member(group, userId(user), membership)));
        }

        /**
         * An assignment to the user {@code user} or the group {@code group} of {@code role} (a built-in role's id, or
         * {@code custom/<id>}) over the scope of {@code team}, {@code kind} and {@code pattern}, made by {@code managedBy}'s
         * administrator when given, ending at {@code notAfter} when given: its id.
         */
        public long assign(Optional<String> user, Optional<String> group, String role, Optional<String> team, Optional<String> kind,
                           String pattern, Optional<String> managedBy, Optional<Instant> notAfter) {
            lock.lock();
            try {
                long id = state.nextAssignment++;
                Optional<String> own = role.startsWith(dev.rail8.runtime.access.Grant.CUSTOM) ? Optional.of(role.substring(dev.rail8.runtime.access.Grant.CUSTOM.length())) : Optional.empty();
                state.model.assignments.add(new Assigned(id, user.map(this::userId), group, own.isPresent() ? Optional.empty() : Optional.of(role),
                        own, team, kind, pattern, managedBy, notAfter));
                return id;
            } finally {
                lock.unlock();
            }
        }

        /** The assignment {@code id} removed. */
        public void unassign(long id) {
            model(m -> m.assignments.removeIf(a -> a.id() == id));
        }

        /** The object {@code kind} {@code name} marked protected. */
        public void protect(String kind, String name) {
            model(m -> m.protectedObjects.add(new Tx.MarkRow(kind, name)));
        }

        /** {@code team} owns the objects of {@code kind} that {@code pattern} matches. */
        public void owns(String team, String kind, String pattern) {
            model(m -> m.owners.add(new Tx.OwnerRow(kind, pattern, team)));
        }

        private long userId(String name) {
            return state.user(name, Tx.Lock.NONE).orElseThrow(() -> new IllegalArgumentException("no user " + name)).id();
        }

        private void model(java.util.function.Consumer<Model> change) {
            lock.lock();
            try {
                change.accept(state.model);
            } finally {
                lock.unlock();
            }
        }

        /**
         * Every audit row written, oldest first, each as {@code {at, actor, action, subject, detail, user, via, credential}}.
         */
        public List<JsonObject> audit() {
            lock.lock();
            try {
                return state.audit.stream().map(a -> new JsonObject().put("at", a.at().toString()).put("actor", a.actor())
                        .put("action", a.action()).put("subject", a.subject()).put("detail", a.detail().copy())
                        .put("user", a.user().isPresent() ? a.user().getAsLong() : null).put("via", a.via())
                        .put("credential", a.credential().orElse(null))).toList();
            } finally {
                lock.unlock();
            }
        }
    }

    /** One copy of the store's tables. */
    private static final class State implements Tx {

        private boolean bridgeOpen = true;
        private long nextUser = 1;
        private long nextAssignment = 1;
        private final Map<Long, UserRow> users = new HashMap<>();
        private final Map<Long, Map<Role, Held>> grants = new HashMap<>();
        private Model model = new Model();
        private final Map<String, SessionRow> sessions = new HashMap<>();
        private final Map<String, TokenRow> tokens = new HashMap<>();
        private final Map<String, DeviceRow> devices = new HashMap<>();
        private int ceiling = 365;
        private final Map<List<String>, Limit> limits = new HashMap<>();
        private final List<AuditRow> audit = new ArrayList<>();

        State copy() {
            State c = new State();
            c.bridgeOpen = bridgeOpen;
            c.nextUser = nextUser;
            c.nextAssignment = nextAssignment;
            c.model = model.copy();
            c.users.putAll(users);
            grants.forEach((user, held) -> c.grants.put(user, new EnumMap<>(held)));
            c.sessions.putAll(sessions);
            c.tokens.putAll(tokens);
            c.devices.putAll(devices);
            c.ceiling = ceiling;
            c.limits.putAll(limits);
            c.audit.addAll(audit);
            return c;
        }

        private UserRow existing(long id) {
            return Objects.requireNonNull(users.get(id), "user " + id);
        }

        private void put(UserRow u) {
            users.put(u.id(), u);
        }

        @Override public BridgeRows bridge(boolean marks) {
            return new BridgeRows(bridgeOpen, model.format, marks ? List.copyOf(model.protectedObjects) : List.of());
        }

        @Override public int format() {
            return model.format;
        }

        /** What the authentication statement reads of the access model for {@code user}. */
        private AccessRows access(long user, boolean marks) {
            List<DirectRow> direct = new ArrayList<>();
            new TreeMap<>(grants.getOrDefault(user, Map.of())).forEach((role, held) -> direct.add(new DirectRow(held.id(), role.id())));
            List<AssignmentRow> reaching = new ArrayList<>();
            for (Assigned a : model.assignments) {
                Optional<GroupRow> group = Optional.empty();
                if (a.group().isPresent()) {
                    List<Membership> memberships = model.members.stream().filter(m -> m.group().equals(a.group().get()) && m.user() == user)
                            .map(Member::membership).toList();
                    if (memberships.isEmpty()) continue;
                    group = Optional.of(new GroupRow(a.group().get(), model.groups.getOrDefault(a.group().get(), Optional.empty()), memberships));
                } else if (a.user().orElseThrow() != user) {
                    continue;
                }
                reaching.add(new AssignmentRow(a.id(), a.role(), a.ownRole(), a.team(), a.kind(), a.pattern(), a.managedBy(), a.notAfter(), group));
            }
            Map<String, List<String>> roles = new HashMap<>();
            reaching.forEach(a -> a.ownRole().ifPresent(id -> roles.put(id, model.roles.getOrDefault(id, List.of()))));
            Set<String> teams = new HashSet<>();
            reaching.forEach(a -> a.team().ifPresent(teams::add));
            Set<String> administers = new HashSet<>();
            model.administrators.stream().filter(x -> x.user() == user).forEach(x -> administers.add(x.team()));
            return new AccessRows(model.format, direct, reaching, roles, administers, model.directoryAge,
                    model.owners.stream().filter(o -> teams.contains(o.team())).toList(), marks ? List.copyOf(model.protectedObjects) : List.of());
        }

        @Override public Optional<UserRow> user(String name, Lock lock) {
            return users.values().stream().filter(u -> u.name().equals(name)).findFirst();
        }

        @Override public Optional<UserRow> user(long id, Lock lock) {
            return Optional.ofNullable(users.get(id));
        }

        @Override public List<UserRow> users() {
            return users.values().stream().sorted(Comparator.comparing(UserRow::name)).toList();
        }

        @Override public long userCount() {
            return users.size();
        }

        @Override public List<Access.Grant> grants(long user) {
            return new TreeMap<>(grants.getOrDefault(user, Map.of())).values().stream().map(Held::grant).toList();
        }

        @Override public Map<Long, List<Access.Grant>> grants() {
            Map<Long, List<Access.Grant>> out = new HashMap<>();
            grants.forEach((user, held) -> {
                if (!held.isEmpty()) out.put(user, new TreeMap<>(held).values().stream().map(Held::grant).toList());
            });
            return out;
        }

        @Override public long unblockedAdministrators() {
            return users.values().stream().filter(u -> u.kind() == Kind.PERSON && u.blockedAt().isEmpty()
                    && grants.getOrDefault(u.id(), Map.of()).containsKey(Role.ADMINISTRATOR)).count();
        }

        @Override public void lockAdministrators() {
            // the store's lock already serializes every transaction
        }

        @Override public OptionalLong insertUser(String name, Kind kind, Optional<String> password, boolean firstPassword,
                                                 Optional<Instant> passwordSetAt, Instant createdAt, String createdBy) {
            if (user(name, Lock.NONE).isPresent()) return OptionalLong.empty();
            long id = nextUser++;
            put(new UserRow(id, name, kind, password, firstPassword, passwordSetAt, 0, createdAt, createdBy, Optional.empty()));
            return OptionalLong.of(id);
        }

        @Override public void grant(long user, Role role, Instant at, String by, String via) {
            Map<Role, Held> held = grants.computeIfAbsent(user, u -> new EnumMap<>(Role.class));
            if (!held.containsKey(role)) held.put(role, new Held(nextAssignment++, new Access.Grant(role, at, by, via)));
        }

        @Override public void revoke(long user, Role role) {
            grants.getOrDefault(user, new EnumMap<>(Role.class)).remove(role);
        }

        @Override public void password(long user, String stored, boolean first, Instant at) {
            UserRow u = existing(user);
            put(new UserRow(u.id(), u.name(), u.kind(), Optional.of(stored), first, Optional.of(at), u.generation() + 1, u.createdAt(),
                    u.createdBy(), u.blockedAt()));
        }

        @Override public void rehash(long user, String old, String stored) {
            UserRow u = existing(user);
            if (!u.password().equals(Optional.of(old))) return;
            put(new UserRow(u.id(), u.name(), u.kind(), Optional.of(stored), u.firstPassword(), u.passwordSetAt(), u.generation(),
                    u.createdAt(), u.createdBy(), u.blockedAt()));
        }

        @Override public void blocked(long user, Optional<Instant> at) {
            UserRow u = existing(user);
            put(new UserRow(u.id(), u.name(), u.kind(), u.password(), u.firstPassword(), u.passwordSetAt(),
                    u.generation() + (at.isPresent() ? 1 : 0), u.createdAt(), u.createdBy(), at));
        }

        @Override public void raiseGeneration(long user) {
            UserRow u = existing(user);
            put(new UserRow(u.id(), u.name(), u.kind(), u.password(), u.firstPassword(), u.passwordSetAt(), u.generation() + 1,
                    u.createdAt(), u.createdBy(), u.blockedAt()));
        }

        @Override public Optional<SessionOfUser> session(String id, boolean marks) {
            SessionRow s = sessions.get(id);
            if (s == null) return Optional.empty();
            return Optional.of(new SessionOfUser(s, existing(s.user()), access(s.user(), marks)));
        }

        @Override public List<SessionRow> sessions(long user) {
            return sessions.values().stream().filter(s -> s.user() == user).toList();
        }

        @Override public List<SessionRow> sessions(Instant now, Instant seenSince) {
            return sessions.values().stream().filter(s -> s.expiresAt().isAfter(now) && !s.lastSeenAt().isBefore(seenSince)).toList();
        }

        @Override public void insertSession(SessionRow row) {
            sessions.put(row.id(), row);
        }

        @Override public int endSessions(long user, Optional<String> except) {
            List<String> ended = sessions.values().stream().filter(s -> s.user() == user && !except.equals(Optional.of(s.id())))
                    .map(SessionRow::id).toList();
            ended.forEach(sessions::remove);
            return ended.size();
        }

        @Override public boolean endSession(String id) {
            return sessions.remove(id) != null;
        }

        @Override public void touch(String id, Instant at) {
            SessionRow s = sessions.get(id);
            if (s == null || !s.lastSeenAt().isBefore(at)) return;
            sessions.put(id, new SessionRow(s.id(), s.user(), s.fingerprint(), s.firstPassword(), s.createdAt(), at, s.expiresAt()));
        }

        @Override public void passwordChanged(String id) {
            SessionRow s = sessions.get(id);
            if (s == null) return;
            sessions.put(id, new SessionRow(s.id(), s.user(), s.fingerprint(), false, s.createdAt(), s.lastSeenAt(), s.expiresAt()));
        }

        @Override public LoginRows loginRows(String name, Optional<String> device) {
            return new LoginRows(user(name, Lock.NONE), device.map(devices::get));
        }

        @Override public List<DeviceRow> devices(long user) {
            return devices.values().stream().filter(d -> d.user() == user).toList();
        }

        @Override public void insertDevice(DeviceRow row) {
            devices.put(row.id(), row);
        }

        @Override public void endDevice(String id) {
            devices.remove(id);
        }

        @Override public Optional<TokenOfUser> token(String id, boolean marks) {
            TokenRow t = tokens.get(id);
            if (t == null) return Optional.empty();
            return Optional.of(new TokenOfUser(t, existing(t.user()), access(t.user(), marks)));
        }

        @Override public List<TokenRow> unrevokedTokens(long user) {
            return tokens.values().stream().filter(t -> t.user() == user && t.revokedAt().isEmpty()).toList();
        }

        @Override public List<Access.Token> liveTokens(OptionalLong user, Instant now, Optional<Instant> until) {
            return tokens.values().stream()
                    .filter(t -> t.revokedAt().isEmpty() && t.expiresAt().isAfter(now) && (user.isEmpty() || user.getAsLong() == t.user())
                            && until.map(u -> !t.expiresAt().isAfter(u)).orElse(true))
                    .sorted(Comparator.comparing(TokenRow::expiresAt).thenComparing(TokenRow::id))
                    .map(t -> new Access.Token(t.id(), existing(t.user()).name(), t.name(), t.createdAt(), t.createdBy(), t.expiresAt(),
                            t.lastUsedAt())).toList();
        }

        @Override public void insertToken(TokenRow row) {
            tokens.put(row.id(), row);
        }

        @Override public boolean revokeToken(String id, Instant at, String by) {
            TokenRow t = tokens.get(id);
            if (t == null || t.revokedAt().isPresent()) return false;
            tokens.put(id, new TokenRow(t.id(), t.user(), t.name(), t.fingerprint(), t.createdAt(), t.createdBy(), t.expiresAt(), t.lastUsedAt(),
                    Optional.of(at)));
            return true;
        }

        @Override public void used(String id, Instant at, Instant before) {
            TokenRow t = tokens.get(id);
            if (t == null || t.lastUsedAt().filter(last -> last.isAfter(before)).isPresent()) return;
            tokens.put(id, new TokenRow(t.id(), t.user(), t.name(), t.fingerprint(), t.createdAt(), t.createdBy(), t.expiresAt(), Optional.of(at),
                    t.revokedAt()));
        }

        @Override public int ceiling(Lock lock) {
            return ceiling;
        }

        @Override public void setCeiling(int maxDays) {
            ceiling = maxDays;
        }

        @Override public int shortenTokens(int maxDays) {
            int shortened = 0;
            for (TokenRow t : List.copyOf(tokens.values())) {
                Instant end = t.createdAt().plus(Duration.ofDays(maxDays));
                if (t.revokedAt().isPresent() || !t.expiresAt().isAfter(end)) continue;
                tokens.put(t.id(), new TokenRow(t.id(), t.user(), t.name(), t.fingerprint(), t.createdAt(), t.createdBy(), end, t.lastUsedAt(),
                        t.revokedAt()));
                shortened++;
            }
            return shortened;
        }

        @Override public OptionalInt claim(String name, String device, Instant at) {
            List<String> key = List.of(name, device);
            Limit l = limits.get(key);
            if (l == null) {
                limits.put(key, new Limit(1, at, Optional.empty()));
                return OptionalInt.of(1);
            }
            if (l.failures() >= 5 && l.lastFailureAt().plus(Accounts.wait(l.failures())).isAfter(at)) return OptionalInt.empty();
            Limit claimed = new Limit(Math.min(l.failures() + 1, 1_000_000), later(l.lastFailureAt(), at), l.auditedAt());
            limits.put(key, claimed);
            return OptionalInt.of(claimed.failures());
        }

        private static Instant later(Instant a, Instant b) {
            return a.isAfter(b) ? a : b;
        }

        @Override public Optional<Limit> limit(String name, String device, boolean forUpdate) {
            return Optional.ofNullable(limits.get(List.of(name, device)));
        }

        @Override public void forgive(String name, String device, int claimed) {
            limits.computeIfPresent(List.of(name, device), (k, l) -> new Limit(Math.max(l.failures() - claimed, 0), l.lastFailureAt(), l.auditedAt()));
        }

        @Override public long limitedNames() {
            return limits.keySet().stream().filter(k -> k.get(1).isEmpty()).count();
        }

        @Override public void forgetLimits(String name) {
            limits.keySet().removeIf(k -> k.get(0).equals(name));
        }

        @Override public void forgetLimit(String name, String device) {
            limits.remove(List.of(name, device));
        }

        @Override public void limitAudited(String name, String device, Instant at) {
            limits.computeIfPresent(List.of(name, device), (k, l) -> new Limit(l.failures(), l.lastFailureAt(), Optional.of(at)));
        }

        @Override public int countRefusalAudit(Instant hour) {
            List<String> key = List.of("*", "*");
            Limit l = limits.get(key);
            Limit counted = l == null ? new Limit(1, hour, Optional.empty())
                    : new Limit(l.lastFailureAt().isBefore(hour) ? 1 : Math.min(l.failures() + 1, 1_000_000), later(l.lastFailureAt(), hour),
                    l.auditedAt());
            limits.put(key, counted);
            return counted.failures();
        }

        @Override public void audit(AuditRow row) {
            audit.add(new AuditRow(row.at(), row.actor(), row.action(), row.subject(), row.detail().copy(), row.user(), row.via(),
                    row.credential()));
        }

        /** The id of a row is its place in the list, from 1, as an identity column would number it. */
        @Override public List<AuditedRow> audit(AuditFilter filter, OptionalLong before, int limit) {
            Comparator<AuditedRow> newestFirst = Comparator.comparing((AuditedRow a) -> a.row().at()).thenComparingLong(AuditedRow::id).reversed();
            List<AuditedRow> all = new ArrayList<>();
            for (int i = 0; i < audit.size(); i++) all.add(new AuditedRow(i + 1, audit.get(i)));
            Optional<AuditedRow> from = before.isPresent() && before.getAsLong() >= 1 && before.getAsLong() <= all.size()
                    ? Optional.of(all.get((int) before.getAsLong() - 1)) : Optional.empty();
            if (before.isPresent() && from.isEmpty()) return List.of();
            Optional<OptionalLong> user = filter.user().map(name -> user(name, Lock.NONE).map(u -> OptionalLong.of(u.id())).orElse(OptionalLong.of(-1)));
            return all.stream().filter(a -> filter.subject().map(a.row().subject()::equals).orElse(true))
                    .filter(a -> user.map(a.row().user()::equals).orElse(true))
                    .filter(a -> filter.action().map(a.row().action()::equals).orElse(true))
                    .filter(a -> filter.from().map(at -> !a.row().at().isBefore(at)).orElse(true))
                    .filter(a -> filter.to().map(a.row().at()::isBefore).orElse(true))
                    .filter(a -> from.isEmpty() || newestFirst.compare(a, from.get()) > 0)
                    .sorted(newestFirst).limit(limit)
                    .map(a -> new AuditedRow(a.id(), new AuditRow(a.row().at(), a.row().actor(), a.row().action(), a.row().subject(),
                            a.row().detail().copy(), a.row().user(), a.row().via(), a.row().credential()))).toList();
        }
    }

    /** A direct role with its id. */
    private record Held(long id, Access.Grant grant) {}

    /** An administrator of a team. */
    private record Administrator(String team, long user) {}

    /** A user in a group by one membership. */
    private record Member(String group, long user, Membership membership) {}

    /** An assignment's row: to a user or a group, a built-in role or one of one's own. */
    private record Assigned(long id, Optional<Long> user, Optional<String> group, Optional<String> role, Optional<String> ownRole,
                            Optional<String> team, Optional<String> kind, String pattern, Optional<String> managedBy, Optional<Instant> notAfter) {}

    /** The access model's tables, as a test writes them: no route writes them yet. */
    private static final class Model {
        private int format;
        private Duration directoryAge = Duration.ofHours(24);
        private final Map<String, List<String>> roles = new HashMap<>();
        private final Set<String> teams = new HashSet<>();
        private final Set<Administrator> administrators = new HashSet<>();
        private final Map<String, Optional<String>> groups = new HashMap<>();
        private final List<Member> members = new ArrayList<>();
        private final List<Assigned> assignments = new ArrayList<>();
        private final List<Tx.MarkRow> protectedObjects = new ArrayList<>();
        private final List<Tx.OwnerRow> owners = new ArrayList<>();

        Model copy() {
            Model c = new Model();
            c.format = format;
            c.directoryAge = directoryAge;
            c.roles.putAll(roles);
            c.teams.addAll(teams);
            c.administrators.addAll(administrators);
            c.groups.putAll(groups);
            c.members.addAll(members);
            c.assignments.addAll(assignments);
            c.protectedObjects.addAll(protectedObjects);
            c.owners.addAll(owners);
            return c;
        }
    }
}
