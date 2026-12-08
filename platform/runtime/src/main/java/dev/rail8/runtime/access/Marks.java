package dev.rail8.runtime.access;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The marks on names a request read: the protected objects, and what the teams it may need own.
 *
 * @param protectedObjects the objects marked protected
 * @param owners the owner marks
 */
public record Marks(Set<Ref> protectedObjects, List<Owned> owners) {

    /** No mark. */
    public static final Marks NONE = new Marks(Set.of(), List.of());

    public Marks {
        protectedObjects = Set.copyOf(protectedObjects);
        owners = List.copyOf(owners);
    }

    /**
     * The mark that governs a change of {@code on}: the object's own when it is marked, else its parent's when that is marked;
     * empty when neither is.
     */
    public Optional<Ref> governing(Ref on) {
        return on.lineage().stream().filter(protectedObjects::contains).findFirst();
    }

    /** The team that owns {@code on}: the one with a mark that matches an object of its lineage, the object itself first. */
    public Optional<String> owner(Ref on) {
        for (Ref r : on.lineage()) {
            for (Owned o : owners) if (o.kind() == r.kind() && Scope.matches(o.pattern(), r.name())) return Optional.of(o.team());
        }
        return Optional.empty();
    }

    /**
     * A team's mark of what it owns.
     *
     * @param kind the kind of the objects it marks
     * @param pattern a name, or a prefix ending in {@code *}
     * @param team the team
     */
    public record Owned(ObjectKind kind, String pattern, String team) {
        public Owned {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(pattern, "pattern");
            Objects.requireNonNull(team, "team");
        }
    }
}
