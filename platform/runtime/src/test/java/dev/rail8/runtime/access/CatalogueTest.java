package dev.rail8.runtime.access;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static dev.rail8.runtime.access.ObjectKind.CONNECTION;
import static dev.rail8.runtime.access.ObjectKind.FLOW;
import static dev.rail8.runtime.access.ObjectKind.PACKAGE;
import static dev.rail8.runtime.access.ObjectKind.PARTY;
import static dev.rail8.runtime.access.ObjectKind.SECRET;
import static dev.rail8.runtime.access.ObjectKind.SYSTEM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The platform's kinds and actions, and the rules of a catalogue. */
class CatalogueTest {

    /** An action's {@code over}, {@code changes} and {@code ownRole}. */
    record Flags(Set<ObjectKind> over, boolean changes, boolean ownRole) {}

    static final Map<String, Flags> TABLE = table();

    private static Map<String, Flags> table() {
        Map<String, Flags> t = new java.util.HashMap<>();
        for (String id : List.of("message.read", "message.body", "message.retry", "message.cancel", "work.release", "work.discard")) {
            t.put(id, new Flags(Set.of(FLOW), false, true));
        }
        t.put("deployment.read", new Flags(Set.of(PACKAGE), false, true));
        t.put("deployment.uses", new Flags(Set.of(SYSTEM, CONNECTION), false, true));
        t.put("package.deploy", new Flags(Set.of(PACKAGE), true, true));
        t.put("package.undeploy", new Flags(Set.of(PACKAGE), true, true));
        t.put("secret.list", new Flags(Set.of(SECRET), false, true));
        t.put("secret.write", new Flags(Set.of(SECRET), true, true));
        t.put("secret.delete", new Flags(Set.of(SECRET), true, true));
        t.put("config.read", new Flags(Set.of(PARTY, SYSTEM, CONNECTION), false, true));
        t.put("config.connections", new Flags(Set.of(SYSTEM, CONNECTION), true, true));
        t.put("config.parties", new Flags(Set.of(PARTY), true, true));
        t.put("config.import", new Flags(Set.of(PARTY, SYSTEM, CONNECTION), true, true));
        t.put("config.run", new Flags(Set.of(CONNECTION), false, true));
        t.put("config.consent", new Flags(Set.of(SECRET), false, true));
        t.put("package.use", new Flags(Set.of(PACKAGE), false, true));
        t.put("connection.use", new Flags(Set.of(CONNECTION), false, true));
        t.put("secret.use", new Flags(Set.of(SECRET), false, true));
        t.put("address.serve", new Flags(Set.of(ObjectKind.ADDRESS), false, true));
        t.put("address.call", new Flags(Set.of(ObjectKind.ADDRESS), false, true));
        for (String id : List.of("git.read", "module.call", "feed.repair", "user.read", "token.read", "audit.read", "access.read")) {
            t.put(id, new Flags(Set.of(), false, true));
        }
        for (String id : List.of("user.create", "roles.change", "administrators.change", "user.block", "user.password-reset", "session.end",
                "token.issue", "token.revoke", "token.ceiling", "access.roles", "access.groups", "access.protect", "access.teams")) {
            t.put(id, new Flags(Set.of(), true, false));
        }
        t.put("team.manage", new Flags(Set.of(ObjectKind.TEAM), true, false));
        return t;
    }

    @Test
    void everyActionCarriesTheFlagsOfTheTable() {
        for (Action a : Action.values()) {
            if (a.id().startsWith("self.")) {
                assertFalse(a.ownRole(), a.id());
                assertEquals(Set.of(), a.over(), a.id());
                continue;
            }
            Flags expected = TABLE.get(a.id());
            assertTrue(expected != null, "the table has " + a.id());
            assertEquals(expected, new Flags(a.over(), a.changes(), a.ownRole()), a.id());
        }
        assertEquals(TABLE.size(), Arrays.stream(Action.values()).filter(a -> !a.id().startsWith("self.")).count(), "no action is missing");
    }

    @Test
    void theUseActionsCarryTheFlagsOfPackageDeployAndTheDeveloperHoldsThem() {
        for (Action use : List.of(Action.PACKAGE_USE, Action.CONNECTION_USE, Action.SECRET_USE, Action.ADDRESS_SERVE, Action.ADDRESS_CALL)) {
            assertEquals(List.of(Action.PACKAGE_DEPLOY.needsSession(), Action.PACKAGE_DEPLOY.emergencyKey(), Action.PACKAGE_DEPLOY.beforeStepOne(),
                    Action.PACKAGE_DEPLOY.who(), Action.PACKAGE_DEPLOY.roles()),
                    List.of(use.needsSession(), use.emergencyKey(), use.beforeStepOne(), use.who(), use.roles()), use.id());
        }
    }

    @Test
    void theNewAccessActionsAreTheAdministratorsAndOnlyAccessReadMayBeDoneWithAToken() {
        for (Action a : List.of(Action.ACCESS_ROLES, Action.ACCESS_GROUPS, Action.ACCESS_PROTECT, Action.ACCESS_TEAMS, Action.TEAM_MANAGE)) {
            assertTrue(a.needsSession(), a.id());
            assertFalse(a.emergencyKey(), a.id());
        }
        assertFalse(Action.ACCESS_READ.needsSession());
        for (Action a : List.of(Action.ACCESS_READ, Action.ACCESS_ROLES, Action.ACCESS_GROUPS, Action.ACCESS_PROTECT, Action.ACCESS_TEAMS)) {
            assertEquals(Set.of(Role.ADMINISTRATOR), a.roles(), a.id());
        }
        assertEquals(Set.of(), Action.TEAM_MANAGE.roles(), "being the team's administrator gives it, never a role");
    }

    @Test
    void theBuiltInCatalogueKnowsItsKindsAndActionsById() {
        Catalogue c = Catalogue.builtIn();
        assertEquals(List.of("package", "flow", "address", "party", "system", "connection", "secret", "team"),
                c.kinds().stream().map(ObjectKind::id).toList());
        assertEquals(Optional.of(Action.MESSAGE_READ), c.action("message.read"));
        assertEquals(Optional.empty(), c.action("table.rows"), "an id this node does not know");
        assertEquals(Optional.empty(), c.kind("table"));
        assertTrue(c.actionsOf(Role.DEVELOPER).contains(Action.SECRET_USE));
        assertFalse(c.actionsOf(Role.OPERATOR).contains(Action.SECRET_USE));
    }

    @Test
    void aModulesActionJoinsTheCatalogueWithItsKinds() {
        ObjectKind table = new ObjectKind("table", ObjectKind.Names.of("[a-z][a-z0-9-]{0,63}(/[a-z][a-z0-9_]{0,62})?"), Optional.of(PACKAGE));
        List<ObjectKind> kinds = new ArrayList<>(ObjectKind.BUILT_IN);
        kinds.add(table);
        List<ActionSpec> actions = new ArrayList<>(Arrays.asList(Action.values()));
        ModuleAction rows = new ModuleAction("table", "rows", Set.of(table), true);
        actions.add(rows);
        Catalogue c = Catalogue.of(kinds, actions);
        assertEquals(Optional.of(rows), c.action("table.rows"));
        assertTrue(rows.ownRole());
        assertEquals(List.of(new Ref(table, "czint/orders"), new Ref(PACKAGE, "czint")), new Ref(table, "czint/orders").lineage());
    }

    @Test
    void aCatalogueRefusesTwiceAnIdAKindItDoesNotHoldAndMoreThanItsLimits() {
        List<ActionSpec> all = Arrays.asList(Action.values());
        assertThrows(IllegalArgumentException.class, () -> Catalogue.of(List.of(PACKAGE, PACKAGE), List.of()));
        assertThrows(IllegalArgumentException.class, () -> Catalogue.of(List.of(FLOW), List.of()), "the parent package is missing");
        assertThrows(IllegalArgumentException.class, () -> Catalogue.of(List.of(PACKAGE), all), "message.read is over flows");
        List<ActionSpec> twice = new ArrayList<>(all);
        twice.add(new ModuleAction("message", "read", Set.of(), false));
        assertThrows(IllegalArgumentException.class, () -> Catalogue.of(ObjectKind.BUILT_IN, twice));
        List<ObjectKind> many = new ArrayList<>();
        for (int i = 0; i <= Catalogue.KINDS_MAX; i++) many.add(new ObjectKind("k" + i, ObjectKind.Names.of("x"), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> Catalogue.of(many, List.of()));
        List<ActionSpec> lots = new ArrayList<>();
        for (int i = 0; i <= Catalogue.ACTIONS_MAX; i++) lots.add(new ModuleAction("m", "a" + i, Set.of(), false));
        assertThrows(IllegalArgumentException.class, () -> Catalogue.of(List.of(), lots));
        assertEquals(Catalogue.ACTIONS_MAX, Catalogue.of(List.of(), lots.subList(0, Catalogue.ACTIONS_MAX)).actions().size());
    }
}
