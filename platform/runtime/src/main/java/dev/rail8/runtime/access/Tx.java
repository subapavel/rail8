package dev.rail8.runtime.access;

import io.vertx.core.json.JsonObject;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The store of {@link Accounts}: the statements of one transaction, or of none. Every instant comes from the node's clock;
 * the store never reads its own.
 */
interface Tx {

    /** How a user's row is read. */
    enum Lock { NONE, SHARE, UPDATE }

    /** A user's row. */
    record UserRow(long id, String name, Kind kind, Optional<String> password, boolean firstPassword, Optional<Instant> passwordSetAt,
                   long generation, Instant createdAt, String createdBy, Optional<Instant> blockedAt) {}

    /** A session's row; {@code fingerprint} as 64 lowercase hex digits. */
    record SessionRow(String id, long user, String fingerprint, boolean firstPassword, Instant createdAt, Instant lastSeenAt,
                      Instant expiresAt) {}

    /** A session with its user and what the user may do, as one read finds them. */
    record SessionOfUser(SessionRow session, UserRow user, AccessRows access) {}

    /** A token's row; {@code fingerprint} as 64 lowercase hex digits. */
    record TokenRow(String id, long user, String name, String fingerprint, Instant createdAt, String createdBy, Instant expiresAt,
                    Optional<Instant> lastUsedAt, Optional<Instant> revokedAt) {}

    /** A token with its user and what the user may do, as one read finds them. */
    record TokenOfUser(TokenRow token, UserRow user, AccessRows access) {}

    /**
     * What the authentication statement reads of the access model for one user, beside the credential's rows.
     *
     * @param format the stored format of the access model
     * @param direct the user's direct roles
     * @param assignments the assignments to the user and to each group the user is in
     * @param ownRoles the actions of each role of one's own those assignments name, by its id
     * @param administers the teams the user administers
     * @param directoryMaxAge how long a directory's membership counts after it was last confirmed
     * @param owners the owner marks of the teams the assignments' scopes name
     * @param protectedObjects the protected objects; read only for a request that may change something, empty otherwise
     */
    record AccessRows(int format, List<DirectRow> direct, List<AssignmentRow> assignments, Map<String, List<String>> ownRoles,
                      Set<String> administers, Duration directoryMaxAge, List<OwnerRow> owners, List<MarkRow> protectedObjects) {}

    /** A direct role: its id and the built-in role's id. */
    record DirectRow(long id, String role) {}

    /**
     * An assignment that reaches a user: its own, or its group's with the group.
     *
     * @param role a built-in role's id, or empty for a role of one's own
     * @param ownRole the id of a role of one's own, or empty for a built-in role
     * @param group the group it comes through, or empty for the user's own
     */
    record AssignmentRow(long id, Optional<String> role, Optional<String> ownRole, Optional<String> team, Optional<String> kind,
                         String pattern, Optional<String> managedBy, Optional<Instant> notAfter, Optional<GroupRow> group) {}

    /** A group with every way the user is in it. */
    record GroupRow(String name, Optional<String> team, List<Membership> memberships) {}

    /** A team's owner mark. */
    record OwnerRow(String kind, String pattern, String team) {}

    /** A protected object's mark. */
    record MarkRow(String kind, String name) {}

    /**
     * What a caller of the bridge reads: whether the marker is open, the access model's format and, for a request that may change
     * something, the protected objects.
     */
    record BridgeRows(boolean open, int format, List<MarkRow> protectedObjects) {}

    /** A device's row; {@code fingerprint} as 64 lowercase hex digits, {@code generation} the user's at its issue. */
    record DeviceRow(String id, long user, String fingerprint, long generation, Instant createdAt, Instant expiresAt) {}

    /** The user a login names and the device it presents, as one read finds them. */
    record LoginRows(Optional<UserRow> user, Optional<DeviceRow> device) {}

    /** A row of the login limit. */
    record Limit(int failures, Instant lastFailureAt, Optional<Instant> auditedAt) {}

    /** An audit row. */
    record AuditRow(Instant at, String actor, String action, String subject, JsonObject detail, OptionalLong user, String via,
                    Optional<String> credential) {}

    /** An audit row as read back, with its id. */
    record AuditedRow(long id, AuditRow row) {}

    /**
     * What a read of the audit keeps; an empty part keeps every row.
     *
     * @param subject the rows of this subject
     * @param user the rows whose {@code user_id} is that of the user of this name; none for a name no user has
     * @param action the rows of this action
     * @param from the rows at this instant or later
     * @param to the rows before this instant
     */
    record AuditFilter(Optional<String> subject, Optional<String> user, Optional<String> action, Optional<Instant> from,
                       Optional<Instant> to) {}

    /** The bridge's marker, the format and, when {@code marks}, the protected objects, in one statement. */
    BridgeRows bridge(boolean marks);

    /** The stored format of the access model. */
    int format();

    Optional<UserRow> user(String name, Lock lock);

    Optional<UserRow> user(long id, Lock lock);

    /** Every user, by name. */
    List<UserRow> users();

    long userCount();

    /** The roles {@code user} holds, by role. */
    List<Access.Grant> grants(long user);

    /** The roles of every user who holds one, by user id, each user's by role. */
    Map<Long, List<Access.Grant>> grants();

    /** The number of unblocked persons who hold the administrator role. */
    long unblockedAdministrators();

    /** The pool's lock of the changes that can lower the number of administrators, held to the transaction's end. */
    void lockAdministrators();

    /** A new user's id; empty when the name is taken. */
    OptionalLong insertUser(String name, Kind kind, Optional<String> password, boolean firstPassword, Optional<Instant> passwordSetAt,
                            Instant createdAt, String createdBy);

    void grant(long user, Role role, Instant at, String by, String via);

    void revoke(long user, Role role);

    /** The password replaced, its first-password flag set, its time {@code at}, the generation raised. */
    void password(long user, String stored, boolean first, Instant at);

    /** The stored hash replaced by one with the current parameters, only while it is still {@code old}. */
    void rehash(long user, String old, String stored);

    /** Blocked at {@code at} (the generation raised), or unblocked when empty. */
    void blocked(long user, Optional<Instant> at);

    void raiseGeneration(long user);

    /** The session {@code id} with its user and what the user may do, in one statement; the protected objects when {@code marks}. */
    Optional<SessionOfUser> session(String id, boolean marks);

    /** Every session row of {@code user}, ended ones included. */
    List<SessionRow> sessions(long user);

    /** The session rows of every user that expire after {@code now} and were last seen at {@code seenSince} or later. */
    List<SessionRow> sessions(Instant now, Instant seenSince);

    void insertSession(SessionRow row);

    /** Every session of {@code user} but {@code except} deleted: their number. */
    int endSessions(long user, Optional<String> except);

    /** The session deleted: whether it was there. */
    boolean endSession(String id);

    /** The session's last request at {@code at}, if later than the one it has. */
    void touch(String id, Instant at);

    /** The session no longer one of a first password. */
    void passwordChanged(String id);

    /** The user named {@code name} and, when given, the device {@code device}, in one statement: both from one snapshot. */
    LoginRows loginRows(String name, Optional<String> device);

    /** Every device row of {@code user}, dead ones included. */
    List<DeviceRow> devices(long user);

    void insertDevice(DeviceRow row);

    /** The device deleted. */
    void endDevice(String id);

    /** The token {@code id} with its user and what the user may do, in one statement; the protected objects when {@code marks}. */
    Optional<TokenOfUser> token(String id, boolean marks);

    /** The unrevoked tokens of {@code user}, expired ones included. */
    List<TokenRow> unrevokedTokens(long user);

    /**
     * The unrevoked tokens that expire after {@code now} and, when given, at {@code until} at the latest: of {@code user}, or of
     * every user when empty; soonest expiry first.
     */
    List<Access.Token> liveTokens(OptionalLong user, Instant now, Optional<Instant> until);

    void insertToken(TokenRow row);

    /** The token revoked at {@code at} by {@code by}, unless it already was: whether it was revoked now. */
    boolean revokeToken(String id, Instant at, String by);

    /** The token's last use at {@code at}, when it has none or its last was at {@code before} at the latest. */
    void used(String id, Instant at, Instant before);

    /** The installation's ceiling of a token's life, in days, its row read with {@code lock}. */
    int ceiling(Lock lock);

    void setCeiling(int maxDays);

    /**
     * Every unrevoked token that expires later than its issue plus {@code maxDays} made to expire then, expired already or not:
     * their number.
     */
    int shortenTokens(int maxDays);

    /**
     * One attempt claimed on the row {@code (name, device)}: its failures with this one, or empty when the row is waiting. The
     * first 5 failures are free; after them each attempt waits 1, 2, 4 and so on, up to 300 seconds, after the last failure.
     */
    OptionalInt claim(String name, String device, Instant at);

    Optional<Limit> limit(String name, String device, boolean forUpdate);

    /** The failures up to a success's own claim forgiven: {@code failures = greatest(failures - claimed, 0)}. */
    void forgive(String name, String device, int claimed);

    /** The number of names the login limit counts. */
    long limitedNames();

    /** Every row of {@code name} deleted. */
    void forgetLimits(String name);

    /** The row {@code (name, device)} of the login limit deleted. */
    void forgetLimit(String name, String device);

    void limitAudited(String name, String device, Instant at);

    /** One more refused login's audit row counted in the hour starting {@code hour}: the count with it. */
    int countRefusalAudit(Instant hour);

    void audit(AuditRow row);

    /**
     * The audit rows {@code filter} keeps, newest first: by {@code at}, then by id, both descending; at most {@code limit}. With
     * {@code before}, only those after the row of that id in this order, none when that row is gone.
     */
    List<AuditedRow> audit(AuditFilter filter, OptionalLong before, int limit);
}
