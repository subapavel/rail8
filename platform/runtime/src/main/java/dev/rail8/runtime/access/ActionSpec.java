package dev.rail8.runtime.access;

import java.util.Set;

/**
 * An action of the catalogue: one of the platform's ({@link Action}) or one a module registers ({@link ModuleAction}).
 */
public sealed interface ActionSpec permits Action, ModuleAction {

    /** The action's id, as the audit, the answers and the rows of roles name it. */
    String id();

    /**
     * The kinds it takes a scope over. Empty: it takes no scope, and only a grant over the whole installation ({@code *}) that
     * is not team-borne gives it.
     */
    Set<ObjectKind> over();

    /** Whether it changes an object's definition or existence: protection binds only these. */
    boolean changes();

    /** Whether a role of one's own may hold it. */
    boolean ownRole();

    /** Whether it needs a person logged in: a token is refused {@code session-required}. */
    boolean needsSession();

    /** Whether the emergency key may do it. */
    boolean emergencyKey();

    /** Whether the shared token and the open loopback API keep it while the bridge is open. */
    boolean beforeStepOne();

    /** What grants it: the roles, or for the caller's own actions who the caller is. */
    Who who();

    /** The built-in roles that hold it. */
    Set<Role> roles();
}
