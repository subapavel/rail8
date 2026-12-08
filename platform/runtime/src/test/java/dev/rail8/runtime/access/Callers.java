package dev.rail8.runtime.access;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/** Callers for tests that decide over today's routes: an account with built-in roles held directly. */
final class Callers {

    /** The instant every caller here was admitted at. */
    static final Instant ADMITTED = Instant.parse("2026-01-01T00:00:00Z");

    private Callers() {}

    /** The account {@code name} ({@code id}, {@code kind}) through {@code via} with {@code credential}, holding {@code roles} directly. */
    static Caller account(long id, String name, Kind kind, Via via, String credential, boolean firstPassword, Role... roles) {
        List<Grant> grants = new ArrayList<>();
        long assignment = 1;
        for (Role role : roles) {
            grants.add(new Grant(assignment++, role.id(), Catalogue.builtIn().actionsOf(role), Scope.ALL, Optional.empty(), Optional.empty(),
                    Optional.empty()));
        }
        return new Caller(OptionalLong.of(id), name, kind, via, Optional.of(credential), firstPassword, grants, Set.of(), Marks.NONE,
                Duration.ofHours(24), ADMITTED, Access.FORMAT);
    }
}
