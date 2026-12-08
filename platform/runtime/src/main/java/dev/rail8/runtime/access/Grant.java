package dev.rail8.runtime.access;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * An assignment that reaches a caller, or one of its direct roles, as the request's authentication statement read it.
 *
 * @param assignment the id of the assignment or of the direct role (one sequence numbers both)
 * @param role the role: a built-in role's id, or {@code custom/<id>} for a role of one's own
 * @param actions the actions the role holds that this node knows
 * @param scope what it covers; {@link Scope#ALL} for a direct role
 * @param through the group it reaches the caller through, or empty when it is the caller's own
 * @param notAfter its end, or empty
 * @param managedBy the team whose administrator made it, or empty
 */
public record Grant(long assignment, String role, Set<ActionSpec> actions, Scope scope, Optional<Through> through,
                    Optional<Instant> notAfter, Optional<String> managedBy) {

    /** The prefix of the id of a role of one's own, as the API and the UI name it. */
    public static final String CUSTOM = "custom/";

    public Grant {
        Objects.requireNonNull(role, "role");
        actions = Set.copyOf(actions);
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(through, "through");
        Objects.requireNonNull(notAfter, "notAfter");
        Objects.requireNonNull(managedBy, "managedBy");
    }

    /** Whether a team's administrator made it, or it comes through a group that has a team. */
    public boolean teamBorne() {
        return team().isPresent();
    }

    /** The team that bears it: the one whose administrator made it, else the team of the group it comes through. */
    Optional<String> team() {
        return managedBy.or(() -> through.flatMap(Through::team));
    }

    /** Whether its role is one of one's own. */
    boolean custom() {
        return role.startsWith(CUSTOM);
    }

    /** Whether its role holds {@code action}: a role of one's own never holds one without {@code ownRole}. */
    boolean holds(ActionSpec action) {
        return actions.contains(action) && (!custom() || action.ownRole());
    }

    /** Whether it is a direct role: a built-in role of the caller's own over the whole installation without an end. */
    boolean direct() {
        return !custom() && scope.all() && through.isEmpty() && notAfter.isEmpty() && managedBy.isEmpty();
    }
}
