package dev.rail8.runtime.access;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A {@link Caller} from the rows its authentication statement read. A row this node cannot read gives nothing: an assignment of a
 * scope it cannot parse is left out, a role it does not know holds no action, an action id it does not know is no action, and a
 * mark of a kind it does not know marks nothing.
 */
final class Snapshot {

    private Snapshot() {}

    /** The caller {@code user} through {@code via}, admitted at {@code admittedAt}, with what {@code rows} read. */
    static Caller caller(Tx.UserRow user, Via via, Optional<String> credential, boolean firstPassword, Tx.AccessRows rows, Instant admittedAt) {
        Catalogue catalogue = Catalogue.builtIn();
        List<Grant> grants = new ArrayList<>();
        for (Tx.DirectRow d : rows.direct()) {
            grants.add(new Grant(d.id(), d.role(), builtIn(d.role(), catalogue), Scope.ALL, Optional.empty(), Optional.empty(), Optional.empty()));
        }
        for (Tx.AssignmentRow a : rows.assignments()) {
            Optional<Scope> scope = Scope.stored(a.team(), a.kind(), a.pattern(), catalogue);
            if (scope.isEmpty()) continue;
            String role = a.role().orElseGet(() -> Grant.CUSTOM + a.ownRole().orElseThrow());
            Set<ActionSpec> actions = a.role().isPresent() ? builtIn(a.role().get(), catalogue) : own(rows.ownRoles().getOrDefault(a.ownRole().orElseThrow(), List.of()), catalogue);
            Optional<Through> through = a.group().map(g -> new Through(g.name(), g.team(), g.memberships()));
            grants.add(new Grant(a.id(), role, actions, scope.get(), through, a.notAfter(), a.managedBy()));
        }
        return new Caller(OptionalLong.of(user.id()), user.name(), user.kind(), via, credential, firstPassword, grants, rows.administers(),
                marks(rows.protectedObjects(), rows.owners()), rows.directoryMaxAge(), admittedAt, rows.format());
    }

    /** The marks of {@code protectedObjects} and {@code owners}, those of a kind or a name this node cannot read left out. */
    static Marks marks(List<Tx.MarkRow> protectedObjects, List<Tx.OwnerRow> owners) {
        Catalogue catalogue = Catalogue.builtIn();
        Set<Ref> marked = new HashSet<>();
        for (Tx.MarkRow m : protectedObjects) {
            catalogue.kind(m.kind()).filter(k -> k.names().name(m.name())).ifPresent(k -> marked.add(new Ref(k, m.name())));
        }
        List<Marks.Owned> owned = new ArrayList<>();
        for (Tx.OwnerRow o : owners) catalogue.kind(o.kind()).ifPresent(k -> owned.add(new Marks.Owned(k, o.pattern(), o.team())));
        return new Marks(marked, owned);
    }

    private static Set<ActionSpec> builtIn(String role, Catalogue catalogue) {
        return Role.byId(role).map(catalogue::actionsOf).orElse(Set.of());
    }

    private static Set<ActionSpec> own(List<String> ids, Catalogue catalogue) {
        Set<ActionSpec> actions = new HashSet<>();
        for (String id : ids) catalogue.action(id).ifPresent(actions::add);
        return actions;
    }
}
