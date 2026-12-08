package dev.rail8.runtime.access;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import static dev.rail8.runtime.access.ObjectKind.ADDRESS;
import static dev.rail8.runtime.access.ObjectKind.CONNECTION;
import static dev.rail8.runtime.access.ObjectKind.FLOW;
import static dev.rail8.runtime.access.ObjectKind.PACKAGE;
import static dev.rail8.runtime.access.ObjectKind.PARTY;
import static dev.rail8.runtime.access.ObjectKind.SECRET;
import static dev.rail8.runtime.access.ObjectKind.SYSTEM;
import static dev.rail8.runtime.access.ObjectKind.TEAM;
import static dev.rail8.runtime.access.Role.ADMINISTRATOR;
import static dev.rail8.runtime.access.Role.CONNECTION_ADMINISTRATOR;
import static dev.rail8.runtime.access.Role.DEVELOPER;
import static dev.rail8.runtime.access.Role.MESSAGE_BODIES;
import static dev.rail8.runtime.access.Role.OPERATOR;
import static dev.rail8.runtime.access.Role.PARTNER_ADMINISTRATOR;
import static dev.rail8.runtime.access.Role.SECRET_ADMINISTRATOR;

/**
 * Every action of the platform's admin API: its id, the roles that grant it, whether it needs a person logged in (a session,
 * never a token), whether the emergency key may do it, whether it existed before users did (the shared token and the open
 * loopback API keep those while the bridge is open), who grants the caller's own actions, the kinds it takes a scope over,
 * whether it changes an object, and whether a role of one's own may hold it.
 */
public enum Action implements ActionSpec {
    MESSAGE_READ("message.read", Who.ROLES, false, false, true, Set.of(FLOW), false, true, OPERATOR),
    MESSAGE_BODY("message.body", Who.ROLES, false, false, true, Set.of(FLOW), false, true, MESSAGE_BODIES),
    MESSAGE_RETRY("message.retry", Who.ROLES, false, false, true, Set.of(FLOW), false, true, OPERATOR),
    MESSAGE_CANCEL("message.cancel", Who.ROLES, false, false, true, Set.of(FLOW), false, true, OPERATOR),
    WORK_RELEASE("work.release", Who.ROLES, false, false, true, Set.of(FLOW), false, true, OPERATOR),
    WORK_DISCARD("work.discard", Who.ROLES, false, false, true, Set.of(FLOW), false, true, OPERATOR),
    FEED_REPAIR("feed.repair", Who.ROLES, false, false, false, Set.of(), false, true, OPERATOR),
    DEPLOYMENT_READ("deployment.read", Who.ROLES, false, false, true, Set.of(PACKAGE), false, true, DEVELOPER, OPERATOR),
    DEPLOYMENT_USES("deployment.uses", Who.ROLES, false, false, true, Set.of(SYSTEM, CONNECTION), false, true, DEVELOPER, OPERATOR,
            CONNECTION_ADMINISTRATOR, PARTNER_ADMINISTRATOR),
    PACKAGE_DEPLOY("package.deploy", Who.ROLES, false, false, true, Set.of(PACKAGE), true, true, DEVELOPER),
    PACKAGE_UNDEPLOY("package.undeploy", Who.ROLES, false, false, true, Set.of(PACKAGE), true, true, DEVELOPER),
    MODULE_CALL("module.call", Who.ROLES, false, false, true, Set.of(), false, true, DEVELOPER),
    GIT_READ("git.read", Who.ROLES, false, false, true, Set.of(), false, true, DEVELOPER, OPERATOR, ADMINISTRATOR),
    USER_READ("user.read", Who.ROLES, false, true, false, Set.of(), false, true, ADMINISTRATOR),
    USER_CREATE("user.create", Who.ROLES, true, true, false, Set.of(), true, false, ADMINISTRATOR),
    ROLES_CHANGE("roles.change", Who.ROLES, true, false, false, Set.of(), true, false, ADMINISTRATOR),
    ADMINISTRATORS_CHANGE("administrators.change", Who.ROLES, true, true, false, Set.of(), true, false, ADMINISTRATOR),
    USER_BLOCK("user.block", Who.ROLES, true, true, false, Set.of(), true, false, ADMINISTRATOR),
    USER_PASSWORD_RESET("user.password-reset", Who.ROLES, true, true, false, Set.of(), true, false, ADMINISTRATOR),
    SESSION_END("session.end", Who.ROLES, true, true, false, Set.of(), true, false, ADMINISTRATOR),
    TOKEN_READ("token.read", Who.ROLES, false, true, false, Set.of(), false, true, ADMINISTRATOR),
    TOKEN_ISSUE("token.issue", Who.ROLES, true, false, false, Set.of(), true, false, ADMINISTRATOR),
    TOKEN_REVOKE("token.revoke", Who.ROLES, true, true, false, Set.of(), true, false, ADMINISTRATOR),
    TOKEN_CEILING("token.ceiling", Who.ROLES, true, false, false, Set.of(), true, false, ADMINISTRATOR),
    AUDIT_READ("audit.read", Who.ROLES, false, false, false, Set.of(), false, true, ADMINISTRATOR),
    SECRET_LIST("secret.list", Who.ROLES, false, false, false, Set.of(SECRET), false, true, DEVELOPER, SECRET_ADMINISTRATOR,
            CONNECTION_ADMINISTRATOR, PARTNER_ADMINISTRATOR),
    SECRET_WRITE("secret.write", Who.ROLES, false, false, false, Set.of(SECRET), true, true, SECRET_ADMINISTRATOR),
    SECRET_DELETE("secret.delete", Who.ROLES, false, false, false, Set.of(SECRET), true, true, SECRET_ADMINISTRATOR),
    CONFIG_READ("config.read", Who.ROLES, false, false, false, Set.of(PARTY, SYSTEM, CONNECTION), false, true, DEVELOPER, OPERATOR,
            CONNECTION_ADMINISTRATOR, PARTNER_ADMINISTRATOR, SECRET_ADMINISTRATOR),
    CONFIG_CONNECTIONS("config.connections", Who.ROLES, false, false, false, Set.of(SYSTEM, CONNECTION), true, true,
            CONNECTION_ADMINISTRATOR),
    CONFIG_RUN("config.run", Who.ROLES, false, false, false, Set.of(CONNECTION), false, true, OPERATOR, CONNECTION_ADMINISTRATOR),
    CONFIG_CONSENT("config.consent", Who.ROLES, false, false, false, Set.of(SECRET), false, true, SECRET_ADMINISTRATOR),
    CONFIG_IMPORT("config.import", Who.ROLES, false, false, false, Set.of(PARTY, SYSTEM, CONNECTION), true, true,
            CONNECTION_ADMINISTRATOR, PARTNER_ADMINISTRATOR),
    CONFIG_PARTNERS("config.parties", Who.ROLES, false, false, false, Set.of(PARTY), true, true, PARTNER_ADMINISTRATOR),
    PACKAGE_USE("package.use", Who.ROLES, false, false, true, Set.of(PACKAGE), false, true, DEVELOPER),
    CONNECTION_USE("connection.use", Who.ROLES, false, false, true, Set.of(CONNECTION), false, true, DEVELOPER),
    SECRET_USE("secret.use", Who.ROLES, false, false, true, Set.of(SECRET), false, true, DEVELOPER),
    ADDRESS_SERVE("address.serve", Who.ROLES, false, false, true, Set.of(ADDRESS), false, true, DEVELOPER),
    ADDRESS_CALL("address.call", Who.ROLES, false, false, true, Set.of(ADDRESS), false, true, DEVELOPER),
    ACCESS_READ("access.read", Who.ROLES, false, false, false, Set.of(), false, true, ADMINISTRATOR),
    ACCESS_ROLES("access.roles", Who.ROLES, true, false, false, Set.of(), true, false, ADMINISTRATOR),
    ACCESS_GROUPS("access.groups", Who.ROLES, true, false, false, Set.of(), true, false, ADMINISTRATOR),
    ACCESS_PROTECT("access.protect", Who.ROLES, true, false, false, Set.of(), true, false, ADMINISTRATOR),
    ACCESS_TEAMS("access.teams", Who.ROLES, true, false, false, Set.of(), true, false, ADMINISTRATOR),
    /** A team's administration: being the team's administrator gives it, never a role. */
    TEAM_MANAGE("team.manage", Who.ROLES, true, false, false, Set.of(TEAM), true, false),
    SELF_READ("self.read", Who.EVERY, false, true, false, Set.of(), false, false),
    SELF_PASSWORD("self.password", Who.PERSON, true, false, false, Set.of(), false, false),
    SELF_LOGOUT("self.logout", Who.SESSION, true, false, false, Set.of(), false, false),
    SELF_TOKENS("self.tokens", Who.PERSON, false, false, false, Set.of(), false, false),
    SELF_TOKEN_ISSUE("self.token-issue", Who.PERSON, true, false, false, Set.of(), false, false);

    private final String id;
    private final Who who;
    private final boolean needsSession;
    private final boolean emergencyKey;
    private final boolean beforeStepOne;
    private final Set<ObjectKind> over;
    private final boolean changes;
    private final boolean ownRole;
    private final Set<Role> roles;

    Action(String id, Who who, boolean needsSession, boolean emergencyKey, boolean beforeStepOne, Set<ObjectKind> over, boolean changes,
           boolean ownRole, Role... roles) {
        this.id = id;
        this.who = who;
        this.needsSession = needsSession;
        this.emergencyKey = emergencyKey;
        this.beforeStepOne = beforeStepOne;
        this.over = over;
        this.changes = changes;
        this.ownRole = ownRole;
        this.roles = roles.length == 0 ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(Arrays.asList(roles)));
    }

    @Override
    public String id() {
        return id;
    }

    /** The roles that grant it; empty for the caller's own actions, which {@link #who()} grants. */
    @Override
    public Set<Role> roles() {
        return roles;
    }

    /** Whether it needs a person logged in: a token of a user who holds the role is refused {@code session-required}. */
    @Override
    public boolean needsSession() {
        return needsSession;
    }

    /** Whether the emergency key may do it. */
    @Override
    public boolean emergencyKey() {
        return emergencyKey;
    }

    /**
     * Whether the shared token and the open loopback API keep it while the bridge is open: the actions that existed before users
     * did, {@code git.read}, a read with no secret that the UI's development server reads with the shared token, and
     * {@code deployment.uses}, which took over a route of {@code deployment.read}.
     */
    @Override
    public boolean beforeStepOne() {
        return beforeStepOne;
    }

    /** What grants it: the roles, or for the caller's own actions who the caller is. */
    @Override
    public Who who() {
        return who;
    }

    @Override
    public Set<ObjectKind> over() {
        return over;
    }

    @Override
    public boolean changes() {
        return changes;
    }

    @Override
    public boolean ownRole() {
        return ownRole;
    }
}
