package dev.rail8.runtime.access;

import dev.rail8.core.audit.Actor;
import dev.rail8.runtime.refusal.RefusalCode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who made an admin request, as {@link Access#authenticate} found it with one statement, and the decision of what it may do. Every
 * decision is pure code over what that statement read: it reads no clock and no store, so a request decides the same at its door
 * and inside a store's transaction.
 *
 * @param user the user's id, or empty for a caller without an account
 * @param name the user's name; for a caller without an account the name the audit records ({@code emergency-key}, or the
 *             declared actor of the shared token and the open loopback API)
 * @param kind the account's kind, {@link Kind#NONE} without one
 * @param via how the caller proved who it is
 * @param credential the id of the session or the token, never its secret
 * @param firstPassword whether the session was opened with a first password
 * @param grants the caller's direct roles and the assignments that reach it, its own and its groups'
 * @param administers the teams the caller administers
 * @param marks the protected objects (read for a request that is not a GET) and the owner marks of the teams its grants name
 * @param directoryMaxAge how long a directory's membership counts after the sign-in that last confirmed it
 * @param admittedAt when the request was admitted: read once from the node's clock, and every end is judged against it
 * @param format the format of the access model the store holds
 */
public record Caller(OptionalLong user, String name, Kind kind, Via via, Optional<String> credential, boolean firstPassword,
                     List<Grant> grants, Set<String> administers, Marks marks, Duration directoryMaxAge, Instant admittedAt, int format) {

    /** The emergency key's name in the audit. */
    public static final String EMERGENCY_KEY = "emergency-key";

    private static final Set<Action> FIRST_PASSWORD = Set.of(Action.SELF_READ, Action.SELF_PASSWORD, Action.SELF_LOGOUT);

    public Caller {
        Objects.requireNonNull(user, "user");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(via, "via");
        Objects.requireNonNull(credential, "credential");
        grants = List.copyOf(grants);
        administers = Set.copyOf(administers);
        Objects.requireNonNull(marks, "marks");
        Objects.requireNonNull(directoryMaxAge, "directoryMaxAge");
        Objects.requireNonNull(admittedAt, "admittedAt");
    }

    /** The emergency key, admitted at {@code admittedAt} with the store's {@code format}: no account, no grant. */
    public static Caller emergencyKey(Instant admittedAt, int format) {
        return new Caller(OptionalLong.empty(), EMERGENCY_KEY, Kind.NONE, Via.EMERGENCY_KEY, Optional.empty(), false, List.of(), Set.of(),
                Marks.NONE, Duration.ZERO, admittedAt, format);
    }

    /**
     * The shared token or the open loopback API ({@code via}), named in the audit by {@code actor}, with the protected objects
     * {@code marks}, which bind it as they bind every caller decided by grants.
     */
    public static Caller bridge(Via via, String actor, Marks marks, Instant admittedAt, int format) {
        if (via != Via.SHARED_TOKEN && via != Via.LOCAL) throw new IllegalArgumentException("not a caller of the bridge: " + via);
        return new Caller(OptionalLong.empty(), actor, Kind.NONE, via, Optional.empty(), false, List.of(), Set.of(), marks, Duration.ZERO,
                admittedAt, format);
    }

    /**
     * Whether this caller may do {@code action}, and why. In this order: the shared token counts as one grant over {@code *} of
     * the actions that existed before users and the emergency key's, the open loopback API of those that existed before users and
     * the ones every caller may do; the emergency key does only its own; a session of a first password only reads itself, changes
     * the password and logs out; a token nothing that needs a session; the caller's own actions go by who the caller is;
     * {@code team.manage} over a team by whether the caller administers it; every other action by the grants.
     *
     * <p>A grant counts when its role holds the action (a role of one's own never one without {@code ownRole}), its end is after
     * {@link #admittedAt}, it is the caller's own or some membership behind it is by hand or was confirmed within
     * {@link #directoryMaxAge}, and, when it is team-borne, the action takes a scope and the caller does not administer that team.
     * A counted grant gives an action without a scope when its scope is {@code *}, and an action over an object when its scope
     * covers the object; when the action changes a protected object, only a grant that is not team-borne and whose scope names,
     * with its kind and without a star, the object that carries the governing mark, or the object itself, gives it.
     *
     * @param on the object, for an action that takes a scope; empty for one that takes none
     * @throws IllegalArgumentException for an action that takes a scope without its object, an object of a kind the action takes
     *                                  no scope over, or an object for an action that takes none
     */
    public Decision decide(ActionSpec action, Optional<Ref> on) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(on, "on");
        if (action.over().isEmpty() && on.isPresent()) throw new IllegalArgumentException(action.id() + " takes no object");
        if (!action.over().isEmpty() && on.isEmpty()) throw new IllegalArgumentException(action.id() + " takes a scope: it is decided with its object");
        on.filter(o -> !action.over().contains(o.kind())).ifPresent(o -> {
            throw new IllegalArgumentException(action.id() + " takes no scope over " + o.kind().id());
        });
        Optional<Boolean> before = beforeGrants(action);
        if (before.isPresent()) {
            if (!before.get()) return refused(credentialRefusal(action), action, Map.of());
            boolean bridge = via == Via.SHARED_TOKEN || via == Via.LOCAL;
            if (bridge && on.isPresent() && action.changes() && marks.governing(on.get()).isPresent()) {
                return refused(RefusalCode.PROTECTED, action, Map.of());
            }
            return new Decision.Granted(List.of());
        }
        if (action == Action.TEAM_MANAGE) {
            return administers.contains(on.orElseThrow().name()) ? new Decision.Granted(List.of()) : refused(RefusalCode.NOT_ALLOWED, action, Map.of());
        }
        List<Grant> giving = new ArrayList<>();
        Map<Grant, Why> near = new LinkedHashMap<>();
        boolean counted = false;
        boolean covered = false;
        Optional<Ref> governing = on.filter(o -> action.changes()).flatMap(marks::governing);
        for (Grant g : grants) {
            if (!g.holds(action)) {
                if (unknownHere(g) && on.map(o -> g.scope().covers(o, marks)).orElse(true)) near.put(g, Why.UNKNOWN_HERE);
                continue;
            }
            Optional<Why> uncounted = uncounted(g, action);
            if (uncounted.isPresent()) {
                near.put(g, uncounted.get());
                continue;
            }
            counted = true;
            if (on.isEmpty()) {
                if (g.scope().all()) giving.add(g);
                else near.put(g, Why.NEEDS_WHOLE_INSTALLATION);
            } else if (!g.scope().covers(on.get(), marks)) {
                near.put(g, Why.OUT_OF_SCOPE);
            } else if (governing.isPresent() && !namesProtected(g, on.get(), governing.get())) {
                covered = true;
                near.put(g, Why.PROTECTED);
            } else {
                giving.add(g);
            }
        }
        if (!giving.isEmpty()) return new Decision.Granted(giving);
        RefusalCode code = !counted ? RefusalCode.NOT_ALLOWED : covered ? RefusalCode.PROTECTED : RefusalCode.OUT_OF_SCOPE;
        return refused(code, action, near);
    }

    /** Whether some counted grant holds {@code action}, over anything: the door of a list and of a route whose object comes later. */
    public boolean holds(ActionSpec action) {
        Objects.requireNonNull(action, "action");
        Optional<Boolean> before = beforeGrants(action);
        if (before.isPresent()) return before.get();
        if (action == Action.TEAM_MANAGE) return !administers.isEmpty();
        return grants.stream().anyMatch(g -> g.holds(action) && uncounted(g, action).isEmpty());
    }

    /** Whether a counted grant holds {@code action} with the scope {@code *}: the door of a route about the whole installation. */
    public boolean overAll(ActionSpec action) {
        Objects.requireNonNull(action, "action");
        Optional<Boolean> before = beforeGrants(action);
        if (before.isPresent()) return before.get();
        if (action == Action.TEAM_MANAGE) return false;
        return grants.stream().anyMatch(g -> g.holds(action) && uncounted(g, action).isEmpty() && g.scope().all());
    }

    /**
     * Whether this caller may do {@code action} at a route of today, which names no object: {@link #overAll}. {@code pkg} is taken
     * and ignored.
     */
    public boolean may(Action action, PackageRef pkg) {
        Objects.requireNonNull(pkg, "pkg");
        return overAll(action);
    }

    /**
     * Why this caller may not do {@code action} on {@code pkg}, or empty when it may: a 403 of {@code password-change-required}
     * for a session of a first password, {@code session-required} for a token of an action that needs a session,
     * {@code not-allowed} otherwise; each names the roles that grant it. {@link #require} throws exactly this refusal.
     */
    public Optional<AccessRefused> refusal(Action action, PackageRef pkg) {
        if (may(action, pkg)) return Optional.empty();
        RefusalCode code = credentialRefusal(action);
        if (code == RefusalCode.PASSWORD_CHANGE_REQUIRED) {
            return Optional.of(AccessRefused.forbidden(code, "change the first password before " + action.id(), Map.of("action", action.id()),
                    action.roles()));
        }
        if (code == RefusalCode.SESSION_REQUIRED) {
            return Optional.of(AccessRefused.forbidden(code, action.id() + " needs a person logged in, not a token", Map.of("action", action.id()),
                    action.roles()));
        }
        return Optional.of(AccessRefused.forbidden(RefusalCode.NOT_ALLOWED, action.id() + " is not allowed to " + name + needs(action),
                Map.of("action", action.id(), "caller", name), action.roles()));
    }

    /** {@link #may}, else the 403 of {@link #refusal}. */
    public void require(Action action, PackageRef pkg) {
        Optional<AccessRefused> refused = refusal(action, pkg);
        if (refused.isPresent()) throw refused.get();
    }

    /**
     * {@link #require}, then the audit's actor of the act: this caller's name, user, via and credential, and {@code remote}, the
     * address the request came from. The only way to get an {@link Actor}.
     */
    public Actor acting(Action action, PackageRef pkg, String remote) {
        require(action, pkg);
        return new Actor(name, user, via.id(), credential, remote);
    }

    /** Every action of the platform this caller may do at a route of today ({@link #may}), in the enum's order. */
    public List<Action> actions() {
        return Arrays.stream(Action.values()).filter(a -> may(a, PackageRef.ANY)).toList();
    }

    /** The built-in roles the caller holds directly: over the whole installation, without an end, its own. */
    public Set<Role> roles() {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (Grant g : grants) if (g.direct()) Role.byId(g.role()).ifPresent(roles::add);
        return roles;
    }

    /**
     * What the caller's credential or who it is decides before any grant: allowed, refused, or empty when the grants decide. The
     * shared token and the open loopback API are allowed what they did before users; the emergency key its own actions; a session
     * of a first password nothing but reading itself, the password and the logout; a token nothing that needs a session; the
     * caller's own actions by who it is.
     */
    private Optional<Boolean> beforeGrants(ActionSpec action) {
        return switch (via) {
            case SHARED_TOKEN -> Optional.of(action.beforeStepOne() || action.emergencyKey());
            case LOCAL -> Optional.of(action.beforeStepOne() || action.who() == Who.EVERY);
            case EMERGENCY_KEY -> Optional.of(action.emergencyKey());
            case SESSION, TOKEN -> {
                if (firstPassword && !(action instanceof Action a && FIRST_PASSWORD.contains(a))) yield Optional.of(false);
                if (via == Via.TOKEN && action.needsSession()) yield Optional.of(false);
                yield switch (action.who()) {
                    case EVERY -> Optional.of(true);
                    case PERSON -> Optional.of(kind == Kind.PERSON);
                    case SESSION -> Optional.of(via == Via.SESSION);
                    case ROLES -> Optional.empty();
                };
            }
        };
    }

    /** The code of a refusal decided before the grants, or by the grants holding nothing. */
    private RefusalCode credentialRefusal(ActionSpec action) {
        boolean account = via == Via.SESSION || via == Via.TOKEN;
        if (account && firstPassword && !(action instanceof Action a && FIRST_PASSWORD.contains(a))) return RefusalCode.PASSWORD_CHANGE_REQUIRED;
        if (via == Via.TOKEN && action.needsSession()) return RefusalCode.SESSION_REQUIRED;
        return RefusalCode.NOT_ALLOWED;
    }

    /** Why {@code g}, whose role holds {@code action}, does not count for this request; empty when it counts. */
    private Optional<Why> uncounted(Grant g, ActionSpec action) {
        if (g.notAfter().isPresent() && !g.notAfter().get().isAfter(admittedAt)) return Optional.of(Why.ENDED);
        if (g.through().isPresent() && g.through().get().memberships().stream().noneMatch(this::countsNow)) return Optional.of(Why.MEMBERSHIP_STALE);
        Optional<String> team = g.team();
        if (team.isPresent() && administers.contains(team.get())) return Optional.of(Why.OWN_TEAM);
        if (team.isPresent() && action.over().isEmpty()) return Optional.of(Why.THROUGH_TEAM);
        return Optional.empty();
    }

    /** Whether a membership counts for this request: by hand, or confirmed within the directory's age before its admission. */
    private boolean countsNow(Membership m) {
        return m.source().equals(Membership.BY_HAND) || m.confirmedAt().map(at -> !at.plus(directoryMaxAge).isBefore(admittedAt)).orElse(false);
    }

    /**
     * Whether {@code g} gives a change of the protected {@code on}, whose change {@code governing} governs: it is not team-borne
     * and names the object itself, or the parent that carries the mark when the object carries none.
     */
    private static boolean namesProtected(Grant g, Ref on, Ref governing) {
        return !g.teamBorne() && (g.scope().names(on) || g.scope().names(governing));
    }

    /** Whether {@code g}'s role is neither a built-in role nor a role of one's own this node knows. */
    private static boolean unknownHere(Grant g) {
        return !g.custom() && Role.byId(g.role()).isEmpty();
    }

    private static Decision.Refused refused(RefusalCode code, ActionSpec action, Map<Grant, Why> near) {
        return new Decision.Refused(code, action.roles().stream().map(Role::id).collect(Collectors.toSet()), near);
    }

    private static String needs(Action action) {
        if (action.roles().isEmpty()) return "";
        return ": it needs the role " + action.roles().stream().map(Role::id).sorted().collect(Collectors.joining(" or "));
    }
}
