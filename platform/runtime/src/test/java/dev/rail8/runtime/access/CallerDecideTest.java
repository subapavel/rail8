package dev.rail8.runtime.access;

import dev.rail8.runtime.refusal.RefusalCode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static dev.rail8.runtime.access.ObjectKind.CONNECTION;
import static dev.rail8.runtime.access.ObjectKind.PACKAGE;
import static dev.rail8.runtime.access.ObjectKind.SYSTEM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link Caller#decide}, {@link Caller#holds} and {@link Caller#overAll} over grants made by hand. */
class CallerDecideTest {

    static final Catalogue C = Catalogue.builtIn();
    static final Instant ADMITTED = Instant.parse("2026-03-02T10:00:00Z");
    static final Duration AGE = Duration.ofHours(24);

    static final Ref ORDERS = new Ref(PACKAGE, "czint-orders");
    static final Ref OTHER = new Ref(PACKAGE, "fin-ledger");
    static final Ref SAP = new Ref(SYSTEM, "sap");
    static final Ref SAP_PROD = new Ref(CONNECTION, "sap/prod");

    private long next = 1;

    /** A grant of the built-in {@code role} over {@code scope}: the caller's own, without an end. */
    Grant grant(Role role, String scope) {
        return new Grant(next++, role.id(), C.actionsOf(role), Scope.parse(scope, C), Optional.empty(), Optional.empty(), Optional.empty());
    }

    /** A grant of a role of one's own {@code id} holding {@code actions} over {@code scope}. */
    Grant own(String id, Set<ActionSpec> actions, String scope) {
        return new Grant(next++, Grant.CUSTOM + id, actions, Scope.parse(scope, C), Optional.empty(), Optional.empty(), Optional.empty());
    }

    static Grant ending(Grant g, Instant notAfter) {
        return new Grant(g.assignment(), g.role(), g.actions(), g.scope(), g.through(), Optional.of(notAfter), g.managedBy());
    }

    static Grant through(Grant g, Optional<String> team, Membership... memberships) {
        return new Grant(g.assignment(), g.role(), g.actions(), g.scope(), Optional.of(new Through("g", team, List.of(memberships))),
                g.notAfter(), g.managedBy());
    }

    static Grant managedBy(Grant g, String team) {
        return new Grant(g.assignment(), g.role(), g.actions(), g.scope(), g.through(), g.notAfter(), Optional.of(team));
    }

    static Caller caller(Via via, Set<String> administers, Marks marks, Grant... grants) {
        return new Caller(OptionalLong.of(7), "anna", Kind.PERSON, via, Optional.of("cred"), false, List.of(grants), administers, marks, AGE,
                ADMITTED, Access.FORMAT);
    }

    static Caller caller(Grant... grants) {
        return caller(Via.SESSION, Set.of(), Marks.NONE, grants);
    }

    static Marks protecting(Ref... objects) {
        return new Marks(Set.of(objects), List.of());
    }

    static Decision.Refused refused(Decision d) {
        assertTrue(d instanceof Decision.Refused, "refused: " + d);
        return (Decision.Refused) d;
    }

    static void granted(Decision d, Grant... through) {
        assertEquals(new Decision.Granted(List.of(through)), d);
    }

    @Test
    void aScopedGrantGivesWhatItCoversAndRefusesTheRestOutOfScope() {
        Grant dev = grant(Role.DEVELOPER, "package:czint-orders");
        Caller c = caller(dev);
        granted(c.decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), dev);
        granted(c.decide(Action.DEPLOYMENT_READ, Optional.of(ORDERS)), dev);
        Decision.Refused out = refused(c.decide(Action.PACKAGE_DEPLOY, Optional.of(OTHER)));
        assertEquals(RefusalCode.OUT_OF_SCOPE, out.code());
        assertEquals(Map.of(dev, Why.OUT_OF_SCOPE), out.near());
        assertEquals(Set.of("developer"), out.needs());
    }

    @Test
    void noGrantHoldingTheActionIsNotAllowedNamingTheRolesThatDo() {
        Decision.Refused r = refused(caller(grant(Role.OPERATOR, "*")).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)));
        assertEquals(RefusalCode.NOT_ALLOWED, r.code());
        assertEquals(Set.of("developer"), r.needs());
        assertEquals(Map.of(), r.near());
    }

    @Test
    void anActionWithoutAScopeIsGivenOnlyByTheWholeInstallation() {
        Grant scoped = grant(Role.DEVELOPER, "czint-*");
        Decision.Refused r = refused(caller(scoped).decide(Action.MODULE_CALL, Optional.empty()));
        assertEquals(RefusalCode.OUT_OF_SCOPE, r.code());
        assertEquals(Map.of(scoped, Why.NEEDS_WHOLE_INSTALLATION), r.near());
        Grant all = grant(Role.DEVELOPER, "*");
        granted(caller(scoped, all).decide(Action.MODULE_CALL, Optional.empty()), all);
        Grant kindAll = grant(Role.DEVELOPER, "package:*");
        assertEquals(RefusalCode.OUT_OF_SCOPE, refused(caller(kindAll).decide(Action.MODULE_CALL, Optional.empty())).code(),
                "a kind's * is not the whole installation");
    }

    @Test
    void everyGrantThatGivesIsNamed() {
        Grant a = grant(Role.OPERATOR, "czint-*");
        Grant b = grant(Role.DEVELOPER, "package:czint-orders");
        Grant c = grant(Role.DEVELOPER, "fin-*");
        granted(caller(a, b, c).decide(Action.DEPLOYMENT_READ, Optional.of(ORDERS)), a, b);
    }

    @Test
    void theObjectMustComeWithAScopedActionAndOnlyWithIt() {
        Caller c = caller(grant(Role.DEVELOPER, "*"));
        assertThrows(IllegalArgumentException.class, () -> c.decide(Action.PACKAGE_DEPLOY, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> c.decide(Action.MODULE_CALL, Optional.of(ORDERS)));
        assertThrows(IllegalArgumentException.class, () -> c.decide(Action.PACKAGE_DEPLOY, Optional.of(SAP)), "a kind it takes no scope over");
    }

    @Test
    void aGrantEndsAtItsNotAfterJudgedByTheAdmissionAndNoClock() {
        Grant ended = ending(grant(Role.DEVELOPER, "*"), ADMITTED);
        Decision.Refused r = refused(caller(ended).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)));
        assertEquals(RefusalCode.NOT_ALLOWED, r.code());
        assertEquals(Map.of(ended, Why.ENDED), r.near());
        Grant live = ending(grant(Role.DEVELOPER, "*"), ADMITTED.plusMillis(1));
        granted(caller(live).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), live);
        assertTrue(caller(live).holds(Action.PACKAGE_DEPLOY), "long after the machine's clock passed its end: only the admission counts");
        assertFalse(caller(ended).holds(Action.PACKAGE_DEPLOY));
        assertFalse(caller(ended).overAll(Action.PACKAGE_DEPLOY));
    }

    @Test
    void aGroupsGrantCountsByHandOrWhileItsDirectoryConfirmedItWithinTheAge() {
        Membership byHand = new Membership(Membership.BY_HAND, Optional.empty());
        Membership fresh = new Membership("oidc:corp", Optional.of(ADMITTED.minus(AGE)));
        Membership stale = new Membership("oidc:corp", Optional.of(ADMITTED.minus(AGE).minusMillis(1)));
        for (Membership counts : List.of(byHand, fresh)) {
            Grant g = through(grant(Role.DEVELOPER, "*"), Optional.empty(), counts);
            granted(caller(g).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), g);
        }
        Grant g = through(grant(Role.DEVELOPER, "*"), Optional.empty(), stale);
        Decision.Refused r = refused(caller(g).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)));
        assertEquals(Map.of(g, Why.MEMBERSHIP_STALE), r.near());
        Grant either = through(grant(Role.DEVELOPER, "*"), Optional.empty(), stale, fresh);
        granted(caller(either).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), either);
    }

    @Test
    void aTeamBorneGrantNeverGivesAnActionWithoutAScope() {
        Grant made = managedBy(grant(Role.DEVELOPER, "@czint/*"), "czint");
        Grant group = through(grant(Role.DEVELOPER, "*"), Optional.of("czint"), new Membership(Membership.BY_HAND, Optional.empty()));
        for (Grant g : List.of(made, group)) {
            Decision.Refused r = refused(caller(g).decide(Action.MODULE_CALL, Optional.empty()));
            assertEquals(Map.of(g, Why.THROUGH_TEAM), r.near());
            assertFalse(caller(g).holds(Action.MODULE_CALL));
            assertFalse(caller(g).overAll(Action.MODULE_CALL));
        }
        assertTrue(caller(group).overAll(Action.PACKAGE_DEPLOY), "a scoped action over * through a team's group");
        granted(caller(group).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), group);
    }

    @Test
    void aTeamBorneGrantIsNotCountedForAnAdministratorOfThatTeam() {
        Membership byHand = new Membership(Membership.BY_HAND, Optional.empty());
        Grant made = managedBy(grant(Role.DEVELOPER, "@czint/*"), "czint");
        Grant group = through(grant(Role.DEVELOPER, "*"), Optional.of("czint"), byHand);
        Grant otherTeam = through(grant(Role.DEVELOPER, "*"), Optional.of("fin"), byHand);
        Marks owned = new Marks(Set.of(), List.of(new Marks.Owned(PACKAGE, "czint-*", "czint")));
        Caller admin = caller(Via.SESSION, Set.of("czint"), owned, made, group, otherTeam);
        Decision.Refused mine = refused(caller(Via.SESSION, Set.of("czint"), owned, made, group).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)));
        assertEquals(RefusalCode.NOT_ALLOWED, mine.code());
        assertEquals(Map.of(made, Why.OWN_TEAM, group, Why.OWN_TEAM), mine.near());
        granted(admin.decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), otherTeam);
        granted(caller(Via.SESSION, Set.of(), owned, made).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), made);
    }

    @Test
    void protectionBindsOnlyChangesAndOnlyAGrantThatNamesTheObjectGivesThem() {
        Marks marks = protecting(ORDERS);
        Grant all = grant(Role.DEVELOPER, "*");
        Grant prefix = grant(Role.DEVELOPER, "package:czint-*");
        Grant kindless = grant(Role.DEVELOPER, "czint-*");
        Grant named = grant(Role.DEVELOPER, "package:czint-orders");
        for (Grant g : List.of(all, prefix, kindless)) {
            Caller c = caller(Via.SESSION, Set.of(), marks, g);
            Decision.Refused r = refused(c.decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)));
            assertEquals(RefusalCode.PROTECTED, r.code(), g.scope().text());
            assertEquals(Map.of(g, Why.PROTECTED), r.near());
            granted(c.decide(Action.DEPLOYMENT_READ, Optional.of(ORDERS)), g);
            granted(c.decide(Action.PACKAGE_USE, Optional.of(ORDERS)), g);
            granted(c.decide(Action.PACKAGE_DEPLOY, Optional.of(new Ref(PACKAGE, "czint-billing"))), g);
        }
        granted(caller(Via.SESSION, Set.of(), marks, all, named).decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), named);
    }

    @Test
    void theNearestMarkGoverns() {
        Grant system = grant(Role.CONNECTION_ADMINISTRATOR, "system:sap");
        Grant connection = grant(Role.CONNECTION_ADMINISTRATOR, "connection:sap/prod");
        Caller onlySystemMarked = caller(Via.SESSION, Set.of(), protecting(SAP), system);
        granted(onlySystemMarked.decide(Action.CONFIG_CONNECTIONS, Optional.of(SAP_PROD)), system);
        Caller both = caller(Via.SESSION, Set.of(), protecting(SAP, SAP_PROD), system, connection);
        granted(both.decide(Action.CONFIG_CONNECTIONS, Optional.of(SAP_PROD)), connection);
        Decision.Refused r = refused(caller(Via.SESSION, Set.of(), protecting(SAP, SAP_PROD), system).decide(Action.CONFIG_CONNECTIONS,
                Optional.of(SAP_PROD)));
        assertEquals(RefusalCode.PROTECTED, r.code(), "a scope that names the system does not cover the marked connection");
        granted(caller(Via.SESSION, Set.of(), protecting(SAP, SAP_PROD), system).decide(Action.CONFIG_RUN, Optional.of(SAP_PROD)), system);
    }

    @Test
    void aTeamBorneGrantOrAScopeByOwnerNeverCoversAProtectedChange() {
        Marks marks = new Marks(Set.of(ORDERS), List.of(new Marks.Owned(PACKAGE, "czint-*", "czint")));
        Grant viaTeam = through(grant(Role.DEVELOPER, "package:czint-orders"), Optional.of("czint"),
                new Membership(Membership.BY_HAND, Optional.empty()));
        Grant byOwner = grant(Role.DEVELOPER, "@czint/package:czint-orders");
        for (Grant g : List.of(viaTeam, byOwner)) {
            Caller c = caller(Via.SESSION, Set.of(), marks, g);
            assertEquals(RefusalCode.PROTECTED, refused(c.decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS))).code(), g.scope().text());
            granted(c.decide(Action.DEPLOYMENT_READ, Optional.of(ORDERS)), g);
        }
    }

    @Test
    void aScopeByOwnerCoversWhatTheTeamOwns() {
        Marks marks = new Marks(Set.of(), List.of(new Marks.Owned(PACKAGE, "czint-*", "czint")));
        Grant g = grant(Role.OPERATOR, "@czint/*");
        Caller c = caller(Via.SESSION, Set.of(), marks, g);
        granted(c.decide(Action.MESSAGE_RETRY, Optional.of(Ref.ofFlow("czint-orders/in"))), g);
        assertEquals(RefusalCode.OUT_OF_SCOPE, refused(c.decide(Action.MESSAGE_RETRY, Optional.of(Ref.ofFlow("fin-ledger/in")))).code());
    }

    @Test
    void theBridgeKeepsTodaysActionsAndIsBoundByProtection() {
        Caller shared = Caller.bridge(Via.SHARED_TOKEN, "ci", protecting(ORDERS), ADMITTED, Access.FORMAT);
        Caller local = Caller.bridge(Via.LOCAL, "unknown", protecting(ORDERS), ADMITTED, Access.FORMAT);
        for (Caller c : List.of(shared, local)) {
            granted(c.decide(Action.PACKAGE_DEPLOY, Optional.of(OTHER)));
            granted(c.decide(Action.DEPLOYMENT_READ, Optional.of(ORDERS)));
            granted(c.decide(Action.PACKAGE_USE, Optional.of(ORDERS)), new Grant[0]);
            assertEquals(RefusalCode.PROTECTED, refused(c.decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS))).code(), c.via().id());
            assertEquals(RefusalCode.NOT_ALLOWED, refused(c.decide(Action.ACCESS_READ, Optional.empty())).code());
        }
        Caller key = Caller.emergencyKey(ADMITTED, Access.FORMAT);
        assertEquals(RefusalCode.NOT_ALLOWED, refused(key.decide(Action.PACKAGE_DEPLOY, Optional.of(OTHER))).code());
        granted(key.decide(Action.USER_CREATE, Optional.empty()));
        assertEquals(RefusalCode.NOT_ALLOWED, refused(key.decide(Action.ACCESS_GROUPS, Optional.empty())).code());
    }

    @Test
    void aRoleOfOnesOwnNeverHoldsAnActionWithoutOwnRole() {
        Grant g = own("deployer", Set.of(Action.PACKAGE_DEPLOY, Action.USER_CREATE, Action.MODULE_CALL), "*");
        Caller c = caller(g);
        granted(c.decide(Action.PACKAGE_DEPLOY, Optional.of(ORDERS)), g);
        granted(c.decide(Action.MODULE_CALL, Optional.empty()), g);
        assertEquals(RefusalCode.NOT_ALLOWED, refused(c.decide(Action.USER_CREATE, Optional.empty())).code());
        assertFalse(c.holds(Action.USER_CREATE));
    }

    @Test
    void aRoleThisNodeDoesNotKnowGivesNothingAndSaysSo() {
        Grant unknown = new Grant(next++, "auditor", Set.of(), Scope.ALL, Optional.empty(), Optional.empty(), Optional.empty());
        Decision.Refused r = refused(caller(unknown).decide(Action.MESSAGE_READ, Optional.of(Ref.ofFlow("czint-orders/in"))));
        assertEquals(RefusalCode.NOT_ALLOWED, r.code());
        assertEquals(Map.of(unknown, Why.UNKNOWN_HERE), r.near());
    }

    @Test
    void aTeamIsManagedByItsAdministratorsInASession() {
        Ref czint = new Ref(ObjectKind.TEAM, "czint");
        Caller admin = caller(Via.SESSION, Set.of("czint"), Marks.NONE);
        granted(admin.decide(Action.TEAM_MANAGE, Optional.of(czint)));
        assertEquals(RefusalCode.NOT_ALLOWED, refused(admin.decide(Action.TEAM_MANAGE, Optional.of(new Ref(ObjectKind.TEAM, "fin")))).code());
        assertTrue(admin.holds(Action.TEAM_MANAGE));
        assertFalse(admin.overAll(Action.TEAM_MANAGE));
        Caller token = caller(Via.TOKEN, Set.of("czint"), Marks.NONE);
        assertEquals(RefusalCode.SESSION_REQUIRED, refused(token.decide(Action.TEAM_MANAGE, Optional.of(czint))).code());
        Caller administrator = caller(grant(Role.ADMINISTRATOR, "*"));
        assertEquals(RefusalCode.NOT_ALLOWED, refused(administrator.decide(Action.TEAM_MANAGE, Optional.of(czint))).code(), "never by a role");
    }

    @Test
    void holdsAndOverAllAreTheDoorsOfAListAndOfTheWholeInstallation() {
        Caller scoped = caller(grant(Role.DEVELOPER, "czint-*"));
        assertTrue(scoped.holds(Action.PACKAGE_DEPLOY));
        assertFalse(scoped.overAll(Action.PACKAGE_DEPLOY));
        assertFalse(scoped.holds(Action.MESSAGE_RETRY));
        Caller all = caller(grant(Role.DEVELOPER, "*"));
        assertTrue(all.overAll(Action.PACKAGE_DEPLOY));
        assertTrue(all.may(Action.PACKAGE_DEPLOY, PackageRef.ANY), "today's door is overAll");
        assertFalse(scoped.may(Action.PACKAGE_DEPLOY, PackageRef.ANY));
    }

    @Test
    void theCredentialDecidesBeforeTheGrants() {
        Grant all = grant(Role.ADMINISTRATOR, "*");
        Caller first = new Caller(OptionalLong.of(7), "anna", Kind.PERSON, Via.SESSION, Optional.of("c"), true, List.of(all), Set.of(),
                Marks.NONE, AGE, ADMITTED, Access.FORMAT);
        assertEquals(RefusalCode.PASSWORD_CHANGE_REQUIRED, refused(first.decide(Action.USER_READ, Optional.empty())).code());
        granted(first.decide(Action.SELF_PASSWORD, Optional.empty()));
        Caller token = caller(Via.TOKEN, Set.of(), Marks.NONE, all);
        assertEquals(RefusalCode.SESSION_REQUIRED, refused(token.decide(Action.ACCESS_ROLES, Optional.empty())).code());
        granted(token.decide(Action.ACCESS_READ, Optional.empty()), all);
    }
}
