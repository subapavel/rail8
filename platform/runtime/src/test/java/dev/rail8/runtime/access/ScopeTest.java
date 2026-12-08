package dev.rail8.runtime.access;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A scope's text, what it covers, and what it names. */
class ScopeTest {

    static final Catalogue C = Catalogue.builtIn();

    static Scope scope(String text) {
        return Scope.parse(text, C);
    }

    static Ref ref(ObjectKind kind, String name) {
        return new Ref(kind, name);
    }

    @Test
    void theDesignsExamplesAreScopesAndKeepTheirText() {
        for (String text : List.of("*", "czint-*", "package:czint-orders", "flow:czint-orders/in", "secret:sap.*", "connection:sap/*",
                "@czint/*", "@czint/secret:*", "system:sap", "package:*")) {
            assertEquals(text, scope(text).text(), text);
        }
        assertTrue(scope("*").all());
        assertFalse(scope("package:*").all(), "a kind keeps it to the kind");
        assertFalse(scope("@czint/*").all(), "a team keeps it to the team's");
    }

    @Test
    void aTextThatIsNoScopeIsBadScope() {
        for (String text : List.of("czint-orders", "czint/*", "flow:czint-orders/*/x", "cz*int-*", "package:a*b", "package:Big",
                "package:_x*", "@czint", "@X/*", "", "package:" + "a".repeat(258), "flow:x", "connection:sap", "system:a/b/c")) {
            AccessRefused refused = assertThrows(AccessRefused.class, () -> scope(text), text);
            assertEquals(422, refused.status(), text);
            assertEquals("bad-scope", refused.code().code(), text);
        }
    }

    @Test
    void aKindThisNodeDoesNotKnowIsUnknownKind() {
        AccessRefused refused = assertThrows(AccessRefused.class, () -> scope("table:orders"));
        assertEquals(422, refused.status());
        assertEquals("unknown-kind", refused.code().code());
        assertEquals("table", refused.values().get("kind"));
    }

    @Test
    void aKindlessPrefixMustBeAPossibleBeginningOfSomeName() {
        assertThrows(AccessRefused.class, () -> scope("é*"), "no kind has a name that begins with é");
        assertEquals("!!*", scope("!!*").text(), "an address may begin so");
    }

    @Test
    void aScopeCoversAnObjectWhenSomeObjectOfItsLineageMatches() {
        Ref flow = Ref.ofFlow("czint-orders/in");
        assertTrue(scope("package:czint-orders").covers(flow, Marks.NONE), "a package covers its flows");
        assertTrue(scope("czint-*").covers(flow, Marks.NONE));
        assertTrue(scope("czint-*").covers(ref(ObjectKind.SECRET, "czint-db"), Marks.NONE));
        assertFalse(scope("package:czint-orders").covers(Ref.ofFlow("czint-ordersx/in"), Marks.NONE));
        assertFalse(scope("flow:czint-orders/in").covers(ref(ObjectKind.PACKAGE, "czint-orders"), Marks.NONE), "not upwards");
        assertTrue(scope("system:sap").covers(ref(ObjectKind.CONNECTION, "sap/prod"), Marks.NONE), "a system covers its connections");
        assertFalse(scope("system:sap").covers(ref(ObjectKind.SYSTEM, "sap/erp"), Marks.NONE), "not the system sap/erp");
        assertFalse(scope("system:sap").covers(ref(ObjectKind.CONNECTION, "sap/erp/prod"), Marks.NONE));
        assertTrue(scope("connection:sap/*").covers(ref(ObjectKind.CONNECTION, "sap/erp/prod"), Marks.NONE));
        assertFalse(scope("secret:*").covers(flow, Marks.NONE), "another kind");
    }

    @Test
    void aTeamPartCoversWhatTheTeamOwnsByItsMarks() {
        Marks marks = new Marks(Set.of(), List.of(new Marks.Owned(ObjectKind.PACKAGE, "czint-*", "czint"),
                new Marks.Owned(ObjectKind.SYSTEM, "sap", "czint")));
        assertTrue(scope("@czint/*").covers(Ref.ofFlow("czint-orders/in"), marks), "a flow is owned with its package");
        assertTrue(scope("@czint/connection:*").covers(ref(ObjectKind.CONNECTION, "sap/prod"), marks), "by the system's mark");
        assertFalse(scope("@czint/*").covers(ref(ObjectKind.SECRET, "czint-db"), marks), "no mark on secrets");
        assertFalse(scope("@other/*").covers(Ref.ofFlow("czint-orders/in"), marks));
        assertFalse(scope("@czint/*").covers(Ref.ofFlow("czint-orders/in"), Marks.NONE), "without the marks, nothing");
    }

    @Test
    void aScopeNamesAnObjectWithItsKindWithoutAStarAndWithoutATeam() {
        Ref pkg = ref(ObjectKind.PACKAGE, "czint-orders");
        assertTrue(scope("package:czint-orders").names(pkg));
        assertFalse(scope("package:czint-*").names(pkg));
        assertFalse(scope("@czint/package:czint-orders").names(pkg));
        assertFalse(scope("flow:czint-orders/in").names(pkg));
    }

    @Test
    void aStoredScopeThisNodeCannotReadIsEmpty() {
        assertEquals(Optional.empty(), Scope.stored(Optional.empty(), Optional.of("table"), "orders", C), "a kind it does not know");
        assertEquals(Optional.empty(), Scope.stored(Optional.empty(), Optional.of("package"), "Bad", C), "a name of no package");
        assertEquals(Optional.of(scope("@czint/package:czint-*")), Scope.stored(Optional.of("czint"), Optional.of("package"), "czint-*", C));
    }
}
