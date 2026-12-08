package dev.rail8.runtime.access;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The group a grant reaches its user through.
 *
 * @param group the group's name
 * @param team the team the group belongs to, or empty
 * @param memberships every way the user is in the group
 */
public record Through(String group, Optional<String> team, List<Membership> memberships) {

    public Through {
        Objects.requireNonNull(group, "group");
        Objects.requireNonNull(team, "team");
        memberships = List.copyOf(memberships);
    }
}
